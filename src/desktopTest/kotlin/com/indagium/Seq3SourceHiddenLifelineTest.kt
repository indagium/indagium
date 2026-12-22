package com.indagium

import com.indagium.diagram3.Seq3Authoring
import com.indagium.diagram3.Seq3Delay
import com.indagium.diagram3.Seq3Dialect
import com.indagium.diagram3.Seq3Document
import com.indagium.diagram3.Seq3Fragment
import com.indagium.diagram3.Seq3FragmentKind
import com.indagium.diagram3.Seq3Kind
import com.indagium.diagram3.Seq3Lifeline
import com.indagium.diagram3.Seq3ManualActivation
import com.indagium.diagram3.Seq3Match
import com.indagium.diagram3.Seq3Message
import com.indagium.diagram3.Seq3Note
import com.indagium.diagram3.Seq3Occurrence
import com.indagium.diagram3.Seq3Operand
import com.indagium.diagram3.Seq3SourceImportResult
import com.indagium.diagram3.Seq3StateInvariant
import com.indagium.diagram3.Seq3Visibility
import com.indagium.diagram3.importSeq3Source
import com.indagium.diagram3.toSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Editing the source text while a lifeline is hidden must not touch what the text does not show. */
class Seq3SourceHiddenLifelineTest {
    private fun lifeline(id: String, ordinal: Int, visibility: Seq3Visibility = Seq3Visibility.VISIBLE) =
        Seq3Lifeline(id, id, setOf(id), ordinal, visibility = visibility)

    private fun message(entry: Int, id: String, from: String, to: String?, label: String, kind: Seq3Kind = Seq3Kind.CALL) = Seq3Message(
        id,
        Seq3Match(from, label),
        from,
        to,
        label,
        kind,
        occurrences = listOf(Seq3Occurrence(entry, entry.toLong(), "00:00:0$entry", 1, 1, 'I', label, mapOf("s" to "on"))),
    )

    private val lifelines = listOf(lifeline("A", 0), lifeline("B", 1, Seq3Visibility.HIDDEN), lifeline("C", 2))

    private fun document() = Seq3Document(
        lifelines = lifelines,
        messages = listOf(
            message(1, "m1", "A", "C", "alpha"),
            message(2, "m2", "A", "B", "toHidden"),
            message(3, "m3", "B", "C", "fromHidden"),
            message(4, "m4", "B", "B", "selfHidden", Seq3Kind.SELF),
            message(5, "m5", "B", null, "noteHidden", Seq3Kind.NOTE),
            message(6, "m6", "C", "A", "omega"),
        ),
        fragments = listOf(
            Seq3Fragment(
                "mixed",
                Seq3FragmentKind.ALT,
                "first",
                listOf("m1", "m2", "m6"),
                elseOperands = listOf(Seq3Operand("atHidden", "second", "m2"), Seq3Operand("atShown", "third", "m6")),
            ),
            Seq3Fragment("onlyHidden", Seq3FragmentKind.LOOP, "quiet", listOf("m3", "m4")),
        ),
        notes = listOf(Seq3Note("hiddenNote", "kept", listOf("m3")), Seq3Note("mixedNote", "shared", listOf("m1", "m3"))),
        delays = listOf(Seq3Delay("hiddenGap", "m3", "wait")),
        stateInvariants = listOf(Seq3StateInvariant("hiddenState", "m3", "s")),
        manualActivations = listOf(
            Seq3ManualActivation("onHidden", "B", "m2", endMessageId = "m3"),
            Seq3ManualActivation("fromHiddenRow", "C", "m3", endMessageId = "m6"),
        ),
    )

    private fun import(source: String, dialect: Seq3Dialect, existing: Seq3Document, owns: Boolean = false) =
        assertIs<Seq3SourceImportResult.Success>(importSeq3Source(source, dialect, existing, owns), "$dialect owns=$owns\n$source")

    /** The source without the marker and statement lines of the row labelled [label]. */
    private fun String.rowOf(label: String): Pair<List<String>, List<String>> {
        val lines = lines()
        val arrow = lines.indexOfFirst { it.trim().endsWith(": $label") }
        return (lines.subList(0, arrow - 1) + lines.subList(arrow + 1, lines.size)) to lines.subList(arrow - 1, arrow + 1)
    }

    @Test fun textShowsOnlyWhatTheCanvasShows() {
        Seq3Dialect.entries.forEach { dialect ->
            val source = document().toSource(dialect)
            listOf("toHidden", "fromHidden", "selfHidden", "noteHidden", "needs target", "quiet", "kept", "wait").forEach {
                assertFalse(source.contains(it), "$dialect shows '$it':\n$source")
            }
            assertTrue(source.contains("alpha") && source.contains("omega") && source.contains("third"), source)
        }
    }

    @Test fun unchangedReimportGivesTheSameDocument() {
        val before = document()
        Seq3Dialect.entries.forEach { dialect ->
            listOf(false, true).forEach { owns ->
                val imported = import(before.toSource(dialect), dialect, before, owns)
                assertEquals(before, imported.document, "$dialect owns=$owns")
                assertFalse(imported.evidenceLoss)
            }
        }
    }

    @Test fun renamingAVisibleLabelChangesOnlyThatLabel() {
        val before = document()
        val expected = before.copy(
            messages = before.messages.map {
                if (it.id == "m1") it.copy(labelTemplate = "renamed", authoring = Seq3Authoring.EDITED) else it
            },
        )
        Seq3Dialect.entries.forEach { dialect ->
            listOf(false, true).forEach { owns ->
                val source = before.toSource(dialect).replace(": alpha", ": renamed")
                assertEquals(expected, import(source, dialect, before, owns).document, "$dialect owns=$owns")
            }
        }
    }

    @Test fun aDeletedVisibleMessageStaysDeletedAndHiddenOnesStay() {
        val before = document().copy(manualActivations = emptyList())
        Seq3Dialect.entries.forEach { dialect ->
            // The divider above the deleted row goes too: it would have no row to open its branch on.
            val (rest, _) = before.toSource(dialect).rowOf("omega")
            val divider = rest.indexOfFirst { it.trim() == "else third" }
            val source = rest.filterIndexed { index, _ -> index != divider && index != divider - 1 }.joinToString("\n")

            val imported = import(source, dialect, before)

            assertEquals(before.messages.take(5), imported.document.messages, dialect.name)
            val mixed = imported.document.fragments.first { it.id == "mixed" }
            assertEquals(listOf("m1", "m2"), mixed.messageIds, dialect.name)
            assertEquals(listOf("atHidden"), mixed.elseOperands.map { it.id }, dialect.name)
            assertTrue(imported.evidenceLoss)
        }
    }

    @Test fun hiddenRowsFollowTheirNeighbourWhenVisibleLinesMove() {
        val before = Seq3Document(
            lifelines = lifelines,
            messages = listOf(message(1, "m1", "A", "C", "alpha"), message(2, "h", "A", "B", "toHidden"), message(3, "m3", "C", "A", "omega")),
        )
        Seq3Dialect.entries.forEach { dialect ->
            val (rest, omega) = before.toSource(dialect).rowOf("omega")
            val alphaMarker = rest.indexOfFirst { it.trim().endsWith(": alpha") } - 1
            val moved = (rest.subList(0, alphaMarker) + omega + rest.subList(alphaMarker, rest.size)).joinToString("\n")

            val shown = import(moved, dialect, before).document.let { result ->
                result.copy(lifelines = result.lifelines.map { it.copy(visibility = Seq3Visibility.VISIBLE) })
            }.toSource(dialect)

            val order = listOf("omega", "alpha", "toHidden").map(shown::indexOf)
            assertTrue(order.all { it >= 0 } && order == order.sorted(), "$dialect:\n$shown")
        }
    }

    @Test fun removingAParticipantThatHiddenRowsStillUseIsRefused() {
        val before = Seq3Document(
            lifelines = lifelines,
            messages = listOf(message(1, "m1", "A", "A", "alpha", Seq3Kind.SELF), message(2, "m2", "C", "B", "toHidden")),
        )
        Seq3Dialect.entries.forEach { dialect ->
            val lines = before.toSource(dialect).lines()
            val declaration = lines.indexOfFirst { it.trim().startsWith("participant") && it.trim().endsWith("C") }
            val source = lines.filterIndexed { index, _ -> index != declaration && index != declaration - 1 }.joinToString("\n")

            val result = importSeq3Source(source, dialect, before, sourceOwnsVisibleLifelines = true)

            assertIs<Seq3SourceImportResult.Failure>(result, "$dialect:\n$source")
        }
    }
}
