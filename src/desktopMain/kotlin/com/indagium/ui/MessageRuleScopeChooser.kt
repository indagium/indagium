@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.indagium.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.model.DANGER_RED

/**
 * The rows of the message-rule scope chooser, shared by the filter panel (inline) and the filter bar (popup): prompt and close
 * button, the pending pattern, "All", then a searchable list of tag and package scopes. The caller supplies the surrounding column.
 *
 * Test tags are "[tagPrefix]-unavailable" and, when [tagParts], also "-cancel", "-all", "-input" and "-option-<index>".
 * [fieldModifier] goes on the scope search field, after [focusRequester].
 */
@Composable
internal fun MessageRuleScopeChooser(
    pending: PendingMessageRuleDraft?,
    options: List<MessageRuleScopeOption>,
    componentUnavailableReason: String?,
    search: MutableState<String>,
    selectedIdx: MutableState<Int>,
    focusRequester: FocusRequester,
    rowPadding: Dp,
    tagPrefix: String,
    tagParts: Boolean,
    onCommit: (MessageRuleScopeOption) -> Unit,
    onCancel: () -> Unit,
    fieldModifier: Modifier = Modifier,
) {
    val tc = tc()
    var scopeSearch by search
    var selected by selectedIdx
    val searchedOptions = remember(options) { options.drop(1) }

    fun tag(part: String): Modifier = if (tagParts) Modifier.testTag("$tagPrefix-$part") else Modifier

    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AppText(
            messageRuleScopePrompt(pending?.include ?: true),
            color = if (pending?.include == false) DANGER_RED else tc.ac,
            fontSize = 10.sp,
            fontFamily = UI,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        SquareIconButton("×", fontSize = 12.sp, onClick = onCancel, modifier = tag("cancel"))
    }
    pending?.let { draft ->
        FullTextHint(pendingMessageRulePatternLabel(draft)) { onTextLayout ->
            AppText(
                pendingMessageRulePatternLabel(draft),
                color = tc.tx,
                fontSize = 11.sp,
                fontFamily = MONO,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
                onTextLayout = onTextLayout,
            )
        }
    }
    HoverBox(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp).then(tag("all")),
        baseBg = if (selected == 0) tc.abg else Color.Transparent,
        hoverBg = tc.hv,
        onClick = { onCommit(messageRuleAllScope()) },
    ) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = rowPadding, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            AppText(
                "All",
                color = if (selected == 0) tc.tx else tc.ts,
                fontSize = 11.sp,
                fontFamily = MONO,
            )
        }
    }
    if (componentUnavailableReason != null) {
        AppText(
            "Component scopes unavailable: $componentUnavailableReason",
            color = tc.ts,
            fontSize = 10.sp,
            maxLines = 2,
            modifier = Modifier.testTag("$tagPrefix-unavailable"),
        )
        return
    }
    InlineField(
        scopeSearch,
        { scopeSearch = it; selected = 0 },
        "scope tag or prefix…",
        Modifier.fillMaxWidth()
            .then(tag("input"))
            .focusRequester(focusRequester)
            .then(fieldModifier)
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.DirectionDown -> { selected = (selected + 1).coerceAtMost(options.lastIndex); true }
                    Key.DirectionUp -> { selected = (selected - 1).coerceAtLeast(0); true }
                    Key.Enter, Key.NumPadEnter -> { options.getOrNull(selected)?.let(onCommit); true }
                    Key.Escape -> { onCancel(); true }
                    else -> false
                }
            },
        onClear = { scopeSearch = ""; selected = 0 },
    )
    ScrollableItems(searchedOptions.size, maxDp = 140, scrollToIndex = selected - 1) {
        searchedOptions.forEachIndexed { idx, scope ->
            val optionIndex = idx + 1
            HoverBox(
                modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp).then(tag("option-$optionIndex")),
                baseBg = if (selected == optionIndex) tc.abg else Color.Transparent,
                hoverBg = tc.hv,
                onClick = { onCommit(scope) },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = rowPadding, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AppText(
                        when {
                            scope.isAll -> "all"
                            scope.packagePrefix != null -> "pkg"
                            else -> "tag"
                        },
                        color = tc.td,
                        fontSize = 9.sp,
                        fontFamily = UI,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.width(26.dp),
                    )
                    FullTextHint(
                        scope.label,
                        modifier = Modifier.weight(1f),
                        forceShow = selected == optionIndex,
                    ) { onTextLayout ->
                        AppText(
                            scope.label,
                            color = if (selected == optionIndex) tc.tx else tc.ts,
                            fontSize = 11.sp,
                            fontFamily = MONO,
                            modifier = Modifier.fillMaxWidth(),
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            onTextLayout = onTextLayout,
                        )
                    }
                }
            }
        }
    }
}
