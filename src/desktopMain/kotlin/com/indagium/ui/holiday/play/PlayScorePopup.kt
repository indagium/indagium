package com.indagium.ui.holiday.play

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.indagium.model.HolidayPack
import com.indagium.model.PlayRecord
import com.indagium.ui.AppButton
import com.indagium.ui.AppState
import com.indagium.ui.AppText
import com.indagium.ui.Divider
import com.indagium.ui.LayoutMenuPositionProvider
import com.indagium.ui.MenuLabel
import com.indagium.ui.tc

private const val POPUP_WIDTH_DP = 320
private const val PLACE_WEIGHT = .5f
private const val SCORE_WEIGHT = 1.1f
private const val NUMBER_WEIGHT = 1f
private const val DAY_WEIGHT = 1.6f

internal const val PLAY_SCORES_TAG = "play-scores"

/** The scoreboard of a play theme: the match as it stands, with a way to start over, and the best matches so far, with a way to clear them. */
@Composable
internal fun PlayScorePopup(state: AppState, pack: HolidayPack, match: PlayMatch, beside: Boolean, onDismiss: () -> Unit) {
    val tc = tc()
    val shape = RoundedCornerShape(8.dp)
    var clearing by remember { mutableStateOf(false) }
    val records = state.settings.holiday.playRecords[pack].orEmpty()
    Popup(
        popupPositionProvider = remember(beside) { LayoutMenuPositionProvider(beside) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier.width(POPUP_WIDTH_DP.dp).background(tc.p, shape).border(1.dp, tc.br, shape).padding(vertical = 8.dp).testTag(PLAY_SCORES_TAG),
        ) {
            MenuLabel("This match")
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val tally = match.tally
                val rules = match.rules
                Column(Modifier.weight(1f)) {
                    AppText("${rules.you} ${tally.won} : ${tally.lost} ${rules.rival}", color = tc.tx, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    val round = rules.round.replaceFirstChar(Char::uppercase)
                    val progress = if (match.over) rules.over else "$round ${tally.played + 1} of ${match.rounds}"
                    val won = "${rules.scored.lowercase()} ${tally.scored} · ${rules.saved.lowercase()} ${tally.saved}"
                    AppText("$progress · $won", color = tc.ts, fontSize = 11.sp)
                }
                AppButton("New match", { match.reset(); onDismiss() }, enabled = tally.played > 0, modifier = Modifier.testTag("play-new-match"))
            }
            Divider()
            MenuLabel("Best matches")
            if (records.isEmpty()) {
                AppText(
                    "Play ${match.rounds} ${match.rules.round}s to set the first record.", color = tc.ts, fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            } else {
                RecordRow(listOf("", "Score", match.rules.scored, match.rules.saved, "Streak", "Day"), tc.td, FontWeight.Normal)
                records.forEachIndexed { i, record -> RecordRow(record.cells(i + 1), tc.tx, if (i == 0) FontWeight.Bold else FontWeight.Normal) }
                ClearRecords(clearing, { clearing = it }) {
                    state.clearPlayRecords(pack)
                    clearing = false
                }
            }
        }
    }
}

private fun PlayRecord.cells(place: Int) = listOf("$place", "$won : $lost", "$scored", "$saved", "$streak", day)

@Composable
private fun RecordRow(cells: List<String>, color: Color, weight: FontWeight) {
    val weights = listOf(PLACE_WEIGHT, SCORE_WEIGHT, NUMBER_WEIGHT, NUMBER_WEIGHT, NUMBER_WEIGHT, DAY_WEIGHT)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp)) {
        cells.zip(weights).forEach { (text, share) -> Cell(text, share, color, weight) }
    }
}

@Composable
private fun RowScope.Cell(text: String, share: Float, color: Color, weight: FontWeight) =
    AppText(text, color = color, fontSize = 11.sp, fontWeight = weight, maxLines = 1, modifier = Modifier.weight(share))

// Clearing cannot be undone, so the button asks once more in its own place.
@Composable
private fun ClearRecords(asking: Boolean, onAsk: (Boolean) -> Unit, onClear: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (asking) {
            AppText("Delete all records?", color = tc().ts, fontSize = 12.sp, modifier = Modifier.weight(1f))
            AppButton("Keep", { onAsk(false) })
            AppButton("Delete", onClear, isDanger = true, modifier = Modifier.testTag("play-records-delete"))
        } else {
            AppButton("Reset records…", { onAsk(true) }, modifier = Modifier.testTag("play-records-reset"))
        }
    }
}
