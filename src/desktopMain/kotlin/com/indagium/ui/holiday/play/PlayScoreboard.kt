// The board's place on the stage is the art's.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.PlayRecord
import kotlin.math.min

/** A word beside a toy that says what it is for, shown for a moment when playing starts. */
internal class PlayHint(val text: String, val x: Double, val y: Double, val color: String = PlayEngine.ACCENT)

/** The scoreboard of a match, as the toy `scores` of the art: the score, a lamp for every round, the best match, and the ceremony at the end. */
internal class PlayScoreboard(private val play: PlayEngine, private val hints: List<PlayHint>) {
    private val match = requireNotNull(play.match)

    init {
        play.toy("scores", "Scoreboard: press for the records") { tap = { match.showing = true } }
        match.onRecords = ::show
        show()
    }

    fun show() {
        val tally = match.tally
        val rules = match.rules
        val progress = if (match.over) rules.over else "${rules.round} ${tally.played + 1} of ${match.rounds}"
        play.score("${tally.won} : ${tally.lost}", progress)
        play.part("boardScore").write("${tally.won} : ${tally.lost}")
        val best = match.records.firstOrNull()?.let { "  ·  BEST ${it.won} : ${it.lost}" }.orEmpty()
        play.part("boardLine").write(progress.uppercase() + best)
        val lamps = match.balls
        play.art.parts("lampWon").forEachIndexed { i, lamp -> lamp.opacity = if (lamps.getOrNull(i) == true) 1f else 0f }
        play.art.parts("lampLost").forEachIndexed { i, lamp -> lamp.opacity = if (lamps.getOrNull(i) == false) 1f else 0f }
    }

    fun explain() = hints.forEach { play.fly(it.text, it.x, it.y, size = 18.0, bold = true, color = it.color, vy = -8.0, life = 3.2) }

    /** The player has found out by themself: the hints go. */
    fun understood() {
        play.signs.removeAll { sign -> hints.any { it.text == sign.text } }
    }

    /** Counts one round; whether it was the last of the match, whose result is then called out. */
    fun count(round: PlayRound): Boolean {
        val best = match.records
        val over = match.count(round)
        show()
        if (over) callOut(match.result(), best)
        return over
    }

    private fun callOut(result: PlayRecord, best: List<PlayRecord>) {
        val won = result.won > result.lost
        val word = when {
            won -> "You win"
            result.won < result.lost -> match.rules.lostWord
            else -> "Draw"
        }
        play.after(0.7) {
            play.say("$word ${result.won} : ${result.lost}", 1400.0, 690.0, size = 32.0, life = 3.0)
            if (!won) return@after
            if (match.beats(result, best)) play.say("New record!", 1400.0, 650.0, size = 24.0, color = "two", life = 3.0)
            play.burst(1400.0, 690.0, n = min(30, 10 + result.won * 2))
            play.crowd()
        }
    }
}
