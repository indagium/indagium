package com.indagium

import com.indagium.diagram3.Seq3ArrowRow
import com.indagium.diagram3.Seq3Document
import com.indagium.diagram3.Seq3ElisionRow
import com.indagium.diagram3.Seq3FontRole
import com.indagium.diagram3.Seq3Kind
import com.indagium.diagram3.Seq3LayoutOptions
import com.indagium.diagram3.Seq3Lifeline
import com.indagium.diagram3.Seq3Match
import com.indagium.diagram3.Seq3Message
import com.indagium.diagram3.Seq3MessageNoteRow
import com.indagium.diagram3.Seq3Occurrence
import com.indagium.diagram3.Seq3Repeat
import com.indagium.diagram3.Seq3RowGeometry
import com.indagium.diagram3.Seq3SelfLoopRow
import com.indagium.diagram3.Seq3TextMetrics
import com.indagium.diagram3.Seq3UnresolvedStubRow
import com.indagium.diagram3.Seq3Visibility
import com.indagium.diagram3.layoutSeq3
import com.indagium.diagram3.toMermaid
import com.indagium.diagram3.toPlantUml
import com.indagium.utils.Json
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals

/** The canvas and the Mermaid/PlantUML text draw the same rows, in the same order. */
class Seq3EmissionPlanTest {
    /** One drawn row. [count] is the calls an arrow or stub stands for, or the number an elision row hides. */
    private data class Row(val messageId: String, val entryId: Int?, val count: Int)

    private object Metrics : Seq3TextMetrics {
        override fun width(role: Seq3FontRole, text: String): Double = text.length * 7.0

        override fun lineHeight(role: Seq3FontRole): Double = 16.0
    }

    // Entries are 100 ms apart and cross midnight at entry 10, where the time of day restarts at zero.
    private fun occurrence(entryId: Int): Seq3Occurrence {
        val elapsed = DAY_MILLIS - BEFORE_MIDNIGHT_MILLIS + entryId * 100L
        val timeOfDay = elapsed % DAY_MILLIS
        return Seq3Occurrence(entryId, timeOfDay, "t$timeOfDay", pid = 1, tid = 1, level = 'I', text = "line $entryId", elapsedMillis = elapsed)
    }

    private fun message(
        id: String,
        from: String,
        to: String?,
        vararg entryIds: Int,
        kind: Seq3Kind = Seq3Kind.CALL,
        repeat: Seq3Repeat = Seq3Repeat.EVERY,
    ) = Seq3Message(
        id = id,
        match = Seq3Match(from, id),
        fromLifelineId = from,
        toLifelineId = to,
        labelTemplate = id,
        kind = kind,
        repeat = repeat,
        repeatThreshold = 3,
        occurrences = entryIds.map(::occurrence),
    )

    private val document = Seq3Document(
        lifelines = listOf("A", "B", "C", "H").mapIndexed { i, id ->
            Seq3Lifeline(id, id, setOf(id), i, if (id == "H") Seq3Visibility.HIDDEN else Seq3Visibility.VISIBLE)
        },
        messages = listOf(
            message("every", "A", "B", 1, 16),
            message("firstLast", "B", "A", 2, 17, 18, 19, repeat = Seq3Repeat.FIRST_LAST),
            message("collapsed", "A", "C", 3, 4, 5, 6, repeat = Seq3Repeat.COLLAPSE_ABOVE),
            message("under", "C", "A", 7, 20, repeat = Seq3Repeat.COLLAPSE_ABOVE),
            message("self", "B", "B", 8, kind = Seq3Kind.SELF),
            message("note", "C", null, 9, kind = Seq3Kind.NOTE),
            message("lost", "A", null, 10, kind = Seq3Kind.LOST),
            message("found", "B", null, 11, kind = Seq3Kind.FOUND),
            message("open", "A", null, 12, 13),
            message("toHidden", "A", "H", 14),
            message("fromHidden", "H", "A", 15),
        ),
    )

    private val expected = listOf(
        Row("every", 1, 1),
        Row("firstLast", 2, 1),
        Row("firstLast", null, 2),
        Row("collapsed", 3, 4),
        Row("under", 7, 1),
        Row("self", 8, 1),
        Row("note", 9, 1),
        Row("lost", 10, 1),
        Row("found", 11, 1),
        Row("open", 12, 2),
        Row("every", 16, 1),
        Row("firstLast", 19, 1),
        Row("under", 20, 1),
    )

    // The text writes no repeat count on a stub, so its one stub with two calls reads as one there.
    private val expectedInText = expected.map { if (it.messageId == "open") it.copy(count = 1) else it }

    @Test
    fun theCanvasDrawsTheExpectedRows() {
        val rows = layoutSeq3(document, Seq3LayoutOptions(Metrics)).rows

        assertEquals(expected, rows.map(::rowOf))
    }

    @Test
    fun mermaidWritesTheSameRows() {
        assertEquals(expectedInText, textRows(document.toMermaid()))
    }

    @Test
    fun plantUmlWritesTheSameRows() {
        assertEquals(expectedInText, textRows(document.toPlantUml()))
    }

    private fun rowOf(row: Seq3RowGeometry): Row = Row(
        row.messageId,
        row.occurrenceEntryId,
        when (row) {
            is Seq3ArrowRow -> row.repeatCount
            is Seq3SelfLoopRow -> row.repeatCount
            is Seq3UnresolvedStubRow -> row.repeatCount
            is Seq3MessageNoteRow -> 1
            is Seq3ElisionRow -> row.elidedCount
        },
    )

    // Each message line follows its own source marker; its count is the `×n` it carries.
    private fun textRows(source: String): List<Row> {
        val lines = source.lines()
        return lines.indices.mapNotNull { i ->
            val payload = lines[i].substringAfter("indagium-seq3:v1 ", "")
            if (payload.isEmpty()) return@mapNotNull null
            val marker = Json.decode(String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8)) as Map<*, *>
            if (marker["t"] != "message") return@mapNotNull null
            val count = REPEAT_COUNT.find(lines[i + 1])?.groupValues?.get(1)?.toInt() ?: 1
            Row(marker["id"] as String, (marker["entry"] as? Number)?.toInt(), count)
        }
    }

    private companion object {
        const val DAY_MILLIS = 86_400_000L
        const val BEFORE_MIDNIGHT_MILLIS = 1_000L
        val REPEAT_COUNT = Regex("×(\\d+)")
    }
}
