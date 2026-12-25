package com.indagium.ui.holiday.play

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.indagium.model.HolidayPack
import com.indagium.model.PlayRecord
import com.indagium.ui.AppState
import com.indagium.ui.holiday.withHoliday
import java.time.LocalDate

/** How a ball ended for the player: scored or saved by them, or lost to the other side. */
internal enum class PlayRound { SCORED, SAVED, LOST }

/** The state of a match: [won] and [lost] of its rounds, how the won ones came about, and the current and longest run of won ones. */
internal data class PlayTally(val scored: Int = 0, val saved: Int = 0, val lost: Int = 0, val run: Int = 0, val streak: Int = 0) {
    val won: Int get() = scored + saved
    val played: Int get() = won + lost
}

/** The words of a theme's match: what a [round] is called, the two ways of winning one, the sides, and what is said at the end. */
internal data class PlayMatchRules(
    val round: String,
    val scored: String,
    val saved: String,
    val rounds: Int = 10,
    val you: String = "You",
    val rival: String = "Rival",
    val over: String = "Full time",
    val lostWord: String = "Rival wins",
)

/**
 * A match of [rounds] balls. It starts with the first ball that counts, ends by itself after the last one, and hands a finished one to
 * [onRecord]; the next ball then starts a new match.
 */
@Stable
internal class PlayMatch(val rules: PlayMatchRules) {
    val rounds: Int get() = rules.rounds

    var tally by mutableStateOf(PlayTally())
        private set

    /** The balls of this match in order: true for one the player won. */
    var balls: List<Boolean> = emptyList()
        private set

    /** The best matches so far, best first. */
    var records: List<PlayRecord> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            onRecords()
        }

    /** The table of records changed; the theme's scoreboard shows the best one. */
    var onRecords: () -> Unit = {}

    /** The scoreboard's popup is open: from the toolbar's cup button or a click on the board on the pitch. */
    var showing by mutableStateOf(false)
    var onRecord: (PlayRecord) -> Unit = {}

    /** The player asked for a new match. */
    var onReset: () -> Unit = {}

    val over: Boolean get() = tally.played >= rounds

    /** Counts one ball; whether that was the last one of the match. */
    fun count(round: PlayRound): Boolean {
        val now = if (over) PlayTally() else tally
        balls = (if (over) emptyList() else balls) + (round != PlayRound.LOST)
        val run = if (round == PlayRound.LOST) 0 else now.run + 1
        tally = now.copy(
            scored = now.scored + if (round == PlayRound.SCORED) 1 else 0,
            saved = now.saved + if (round == PlayRound.SAVED) 1 else 0,
            lost = now.lost + if (round == PlayRound.LOST) 1 else 0,
            run = run,
            streak = maxOf(now.streak, run),
        )
        if (over) onRecord(result())
        return over
    }

    /** The match as a record, dated today. */
    fun result(): PlayRecord = tally.run { PlayRecord(won, lost, scored, saved, streak, LocalDate.now().toString()) }

    /** Whether [record] beats every record in [best]. */
    fun beats(record: PlayRecord, best: List<PlayRecord>): Boolean = best.isEmpty() || BEST_FIRST.compare(record, best.first()) < 0

    fun reset() {
        tally = PlayTally()
        balls = emptyList()
        onReset()
    }

    companion object {
        const val RECORDS_KEPT = 5

        /** More won rounds first, then the longer run; of two equal ones the older stays ahead (the sort is stable). */
        val BEST_FIRST: Comparator<PlayRecord> = compareByDescending<PlayRecord> { it.won - it.lost }.thenByDescending { it.streak }
    }
}

/** [this] table with [record] in its place, cut to the best [PlayMatch.RECORDS_KEPT]. */
internal fun List<PlayRecord>.withRecord(record: PlayRecord): List<PlayRecord> =
    (this + record).sortedWith(PlayMatch.BEST_FIRST).take(PlayMatch.RECORDS_KEPT)

internal fun AppState.addPlayRecord(pack: HolidayPack, record: PlayRecord) = updateSettingsWithBackgroundSave { s ->
    s.withHoliday { it.copy(playRecords = it.playRecords + (pack to it.playRecords[pack].orEmpty().withRecord(record))) }
}

internal fun AppState.clearPlayRecords(pack: HolidayPack) = updateSettingsWithBackgroundSave { s ->
    s.withHoliday { it.copy(playRecords = it.playRecords - pack) }
}
